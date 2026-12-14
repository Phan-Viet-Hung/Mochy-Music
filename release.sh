#!/usr/bin/env sh
# Cut a signed release: bump the version, commit, tag, push. Actions does the rest.
#
#   ./release.sh 10.3.1
set -eu

version="${1:?usage: ./release.sh 10.3.1}"
file="app/build.gradle.kts"

current=$(grep 'versionCode =' "$file" | head -n 1 | grep -o '[0-9]\+')
next=$((current + 1))
build=$((next + 1240))

perl -0pi -e "s/versionCode = $current/versionCode = $next/" "$file"
perl -0pi -e "s/versionName = \"[^\"]*\"/versionName = \"$version build#$build\"/" "$file"

git add "$file"
git commit -m "Release $version"
git tag "mochy-$version"
git push origin HEAD "mochy-$version"

echo "Pushed mochy-$version. Watch it: gh run list -w Release -L 1"
