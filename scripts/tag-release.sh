#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
git fetch origin main --tags
commit=$(git log -1 --format=%H origin/main -- VERSION)
version=$(git show "$commit:VERSION")
tag="v$version"
if git show-ref --verify --quiet "refs/tags/$tag"; then
  echo "$tag 已存在，不重复发布" >&2
  exit 1
fi
if [[ $(git rev-parse HEAD) != "$commit" || -n $(git status --porcelain) ]]; then
  echo "请在干净工作区切换至已合并的版本提交 $commit" >&2
  exit 1
fi
python3 scripts/changesets.py check --base HEAD^
python3 scripts/changesets.py notes >/dev/null
git tag -a "$tag" "$commit" -m "RunMeet $tag"
git push origin "refs/tags/$tag"
