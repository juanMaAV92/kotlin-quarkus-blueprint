#!/usr/bin/env bash
# Creates a new service from the files that git tracks here, under its own name and package.
# Runs with the BSD tools of macOS (bash 3.2) and with GNU ones.
#
#   scripts/new-service.sh <name> <package> <destination>
#   scripts/new-service.sh billing-api com.acme.billing ../billing-api
set -euo pipefail
export LC_ALL=C

die() {
  echo "new-service: $1" >&2
  exit 1
}

[ "$#" -eq 3 ] || die "usage: scripts/new-service.sh <name> <package> <destination>"
name=$1
package=$2
destination=${3%/}

# The name goes into Gradle, the logs, Docker (image and containers) and PostgreSQL (database).
[[ $name =~ ^[a-z][a-z0-9]*(-[a-z0-9]+)*$ ]] && [ "${#name}" -le 50 ] ||
  die "invalid name '$name': use lowercase letters, digits and single hyphens, starting with a letter, 50 at most (billing-api)"

# No underscores: ktlint rejects them in a package name, and the build would fail.
[[ $package =~ ^[a-z][a-z0-9]*(\.[a-z][a-z0-9]*)+$ ]] ||
  die "invalid package '$package': use two or more segments of lowercase letters and digits, each starting with a letter (com.acme.billing)"
# Longer ones push lines of the code over the 140 characters ktlint allows.
[ "${#package}" -le 40 ] || die "invalid package '$package': 40 characters at most"

reserved=" abstract as assert boolean break byte case catch char class const continue default do double else enum
extends false final finally float for fun goto if implements import in instanceof int interface is long native
new null object package private protected public return short static strictfp super switch synchronized this
throw throws transient true try typealias typeof val var void volatile when while "
reserved=" ${reserved//$'\n'/ } "
for segment in ${package//./ }; do
  [[ $reserved != *" $segment "* ]] || die "invalid package '$package': '$segment' is a reserved word of Kotlin or Java"
done
case $package in
  java.* | javax.* | jakarta.* | kotlin.*) die "invalid package '$package': '${package%%.*}' belongs to the platform" ;;
  com.juanmaav.blueprint | com.juanmaav.blueprint.* | com.juanmaav.platform | com.juanmaav.platform.*)
    die "invalid package '$package': it is taken by the blueprint or by kotlin-utils"
    ;;
esac

[ -n "$destination" ] || die "the destination is empty"
if [ -e "$destination" ] || [ -L "$destination" ]; then
  die "the destination already exists: $destination"
fi

root=$(cd "$(dirname "$0")/.." && pwd)
git -C "$root" rev-parse --is-inside-work-tree >/dev/null 2>&1 || die "$root is not a git repository: it says which files to copy"

# Everything is built aside and moved at the end: a failure leaves nothing half made.
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
project=$work/project

old_path=com/juanmaav/blueprint
new_path=${package//./\/}
# As it is written inside a regular expression of the code: com\.acme\.billing
new_regex=$(printf '%s' "$package" | sed 's/\./\\\\./g')

# Old spellings become placeholders first, so that a new name or package that holds an old one
# (com.acme.blueprint) is not rewritten twice.
cat >"$work/rename.sed" <<SED
s/com\\\\\\.juanmaav\\\\\\.blueprint/@@REGEX@@/g
s#$old_path#@@PATH@@#g
s/com\\.juanmaav\\.blueprint/@@PACKAGE@@/g
s/kotlin-quarkus-blueprint/@@NAME@@/g
s/Kotlin Quarkus Blueprint/@@NAME@@/g
s/blueprint/@@NAME@@/g
s/"com\\.juanmaav":/"@@PACKAGE@@":/
s/^group = "com\\.juanmaav"/group = "@@GROUP@@"/
s/@@REGEX@@/$new_regex/g
s#@@PATH@@#$new_path#g
s/@@PACKAGE@@/$package/g
s/@@GROUP@@/${package%.*}/g
s/@@NAME@@/$name/g
SED

# Puts the imports back in the order ktlint asks for, which a new package may change:
# everything, then java, javax, kotlin, and the aliases last.
sort_imports() {
  local first last
  first=$(grep -n '^import ' "$1" | head -n 1 | cut -d: -f1) || return 0
  [ -n "$first" ] || return 0
  last=$(grep -n '^import ' "$1" | tail -n 1 | cut -d: -f1)
  {
    head -n "$((first - 1))" "$1"
    sed -n "${first},${last}p" "$1" |
      awk '{ rank = 0 }
        $2 ~ /^java\./ { rank = 1 }
        $2 ~ /^javax\./ { rank = 2 }
        $2 ~ /^kotlin\./ { rank = 3 }
        $3 == "as" { rank = 4 }
        { print rank " " $2 "\t" $0 }' |
      sort | cut -f 2-
    tail -n "+$((last + 1))" "$1"
  } >"$work/sorted"
  cat "$work/sorted" >"$1"
}

git -C "$root" ls-files -z >"$work/files"
while IFS= read -r -d '' file; do
  case $file in
    # The generator stays here. The license is the blueprint's: the new service chooses its own.
    scripts/new-service.sh | LICENSE) continue ;;
  esac
  target=$project/${file/$old_path/$new_path}
  mkdir -p "$(dirname "$target")"
  # -p keeps the executable bit of the scripts and of gradlew.
  cp -p "$root/$file" "$target"
  case $file in
    *.jar) continue ;;
  esac

  # What only makes sense in the blueprint, and the lines that only make sense in a service.
  sed -e '/^ *<!-- blueprint:start -->$/,/^ *<!-- blueprint:end -->$/d' \
    -e '/^ *# blueprint:start$/,/^ *# blueprint:end$/d' \
    -e 's/^<!-- service: \(.*\) -->$/\1/' \
    "$target" >"$work/content"
  # The containers the scripts create carry the name of the service. Those of the load test have
  # fixed names and are removed by force, so they get a suffix that no real container should have.
  case $file in
    scripts/load/*) sed "s/sdd-/$name-load-/g" "$work/content" >"$work/renamed" ;;
    scripts/*) sed "s/sdd-/$name-/g" "$work/content" >"$work/renamed" ;;
    *) cp "$work/content" "$work/renamed" ;;
  esac
  sed -f "$work/rename.sed" "$work/renamed" >"$work/content"
  cat "$work/content" >"$target"

  case $file in
    *.kt) sort_imports "$target" ;;
  esac
done <"$work/files"

mkdir -p "$(dirname "$destination")"
mv "$project" "$destination"
echo "Created $name ($package) in $destination"
echo "It starts with the users example. Next: cd $destination && git init && ./gradlew build"
