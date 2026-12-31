#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
current=$(<VERSION)
branch="release/after-$current"
python3 scripts/changesets.py version
version=$(<VERSION)
if [[ $current == "$version" ]]; then
  if ! git show-ref --verify --quiet "refs/tags/v$current"; then
    echo "版本已合并。管理员在版本提交运行 \`make tag-release\` 发布 v$current。" >> "$GITHUB_STEP_SUMMARY"
  fi
  exit 0
fi

git add -u -- VERSION CHANGELOG.md .changeset
git -c user.name='github-actions[bot]' -c user.email='41898282+github-actions[bot]@users.noreply.github.com' \
  commit -m "chore(release): RunMeet v$version"
python3 scripts/changesets.py check --base HEAD^
# A newer main run may have overtaken this job. Never replace a human's branch.
previous=$(git ls-remote origin "refs/heads/$branch" | cut -f1)
if [[ -n $previous ]]; then
  git fetch origin "refs/heads/$branch"
  test "$(git log -1 --format=%ae "$previous")" = '41898282+github-actions[bot]@users.noreply.github.com'
fi
test "$(git ls-remote origin refs/heads/main | cut -f1)" = "$GITHUB_SHA" || exit 0
git push --force-with-lease="refs/heads/$branch:$previous" origin "HEAD:refs/heads/$branch"

# GITHUB_TOKEN pushes don't trigger pull_request checks on an already open PR.
pr=$(gh pr list --base main --head "$branch" --json url --jq '.[0].url // empty')
if [[ -n $pr ]]; then
  gh workflow run release.yml --ref "$branch"
else
  pr="$GITHUB_SERVER_URL/$GITHUB_REPOSITORY/compare/main...$branch?expand=1"
fi
echo "[创建或查看 RunMeet v$version 版本 PR]($pr)" >> "$GITHUB_STEP_SUMMARY"
python3 scripts/changesets.py notes >> "$GITHUB_STEP_SUMMARY"
