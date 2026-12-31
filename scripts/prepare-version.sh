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

# The PAT also lets this job create the version PR and trigger its checks.
pr=$(gh pr list --base main --head "$branch" --json url --jq '.[0].url // empty')
if [[ -z $pr ]]; then
  pr=$(gh pr create --base main --head "$branch" \
    --title "chore(release): RunMeet v$version" \
    --body "$(cat <<EOF
## 自动版本更新

本 PR 由 CI 根据 Changesets 自动生成。

- 版本：$version
- 请检查 CHANGELOG.md 与版本变更说明。
- 合并后由管理员在版本提交运行 make tag-release，触发正式发布。

请勿手动修改 VERSION 或删除已汇总的 .changeset 条目。
EOF
)")
fi
echo "[创建或查看 RunMeet v$version 版本 PR]($pr)" >> "$GITHUB_STEP_SUMMARY"
python3 scripts/changesets.py notes >> "$GITHUB_STEP_SUMMARY"
