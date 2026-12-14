#!/usr/bin/env sh
# Bring realidkroo's updates into the custom branch and say exactly what collided.
#
#   ./sync-upstream.sh              # upstream/main -> custom
#   ./sync-upstream.sh custom dev   # another branch / another upstream branch
set -eu

branch="${1:-custom}"
upstream_branch="${2:-main}"
remote="${UPSTREAM_REMOTE:-upstream}"

git fetch "$remote" "$upstream_branch"
git checkout "$branch"

if git merge --no-edit "$remote/$upstream_branch"; then
    echo "Synced $remote/$upstream_branch into $branch."
    echo "Next: ./gradlew :app:assembleArm64FossRelease  (or push and let Actions build)"
    exit 0
fi

echo ""
echo "Conflicts in:"
git diff --name-only --diff-filter=U
echo ""
echo "The custom parts live in:"
echo "  app/src/main/kotlin/com/mochyy/mochymusic/tiktok/"
echo "  app/src/main/kotlin/com/mochyy/mochymusic/bookmark/"
echo "  app/src/main/kotlin/com/mochyy/mochymusic/playback/AbRepeat.kt"
echo "  app/src/main/kotlin/com/mochyy/mochymusic/playback/PlaybackTileService.kt"
echo "  app/src/main/kotlin/com/mochyy/mochymusic/ui/player/menu/AbRepeatSheet.kt"
echo "  app/src/main/kotlin/com/mochyy/mochymusic/ui/player/menu/BookmarkSheet.kt"
echo "  updater owner/urls, the release workflow and the version in app/build.gradle.kts"
echo ""
echo "Resolve them, then: git add <files> && git commit"
exit 1
