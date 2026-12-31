"""RunMeet's single-version changesets. Run from the repository root."""

import argparse
import os
from pathlib import Path
import re
import subprocess
from uuid import uuid4

VERSION = Path('VERSION')
LOG = Path('CHANGELOG.md')
CHANGES = Path('.changeset')
LEVELS = {'major': '不兼容变更', 'minor': '新功能', 'patch': '修复与改进'}


def git(*args):
    return subprocess.check_output(['git', *args], text=True)


def parse(version):
    if not re.fullmatch(r'(0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}', version):
        raise ValueError(f'版本号不符合 SemVer：{version}')
    major, minor, patch = map(int, version.split('.'))
    if max(minor, patch) >= 1000 or not 0 < major * 1000000 + minor * 1000 + patch <= 2100000000:
        raise ValueError('版本超出 Android versionCode 范围')
    return [major, minor, patch]


def fragment(text, name):
    lines = text.strip().splitlines()
    if len(lines) != 3 or lines[0] not in LEVELS or lines[1] or not lines[2].strip():
        raise ValueError(f'{name}：首行 major/minor/patch，空一行后写一行更新说明')
    return lines[0], lines[2].strip()


def add():
    level = input('版本级别 (major/minor/patch)：').strip()
    summary = input('面向用户的更新说明：').strip()
    text = f'{level}\n\n{summary}\n'
    fragment(text, 'changeset')
    CHANGES.mkdir(exist_ok=True)
    path = CHANGES / f'{uuid4().hex[:12]}.md'
    path.write_text(text, encoding='utf8')
    print(f'请一并提交 {path}')


def prepare(old, log, changes):
    numbers = parse(old)
    if not log.startswith(f'# RunMeet 更新日志\n\n## {old}\n'):
        raise ValueError('CHANGELOG.md 首个版本必须与 VERSION 一致')
    groups = {level: [] for level in LEVELS}
    for name, text in sorted(changes.items()):
        level, summary = fragment(text, name)
        groups[level].append(f'- {summary}\n')
    if not changes:
        return old, log
    index = next(i for i, group in enumerate(groups.values()) if group)
    numbers[index] += 1
    numbers[index + 1:] = [0] * (2 - index)
    version = '.'.join(map(str, numbers))
    parse(version)
    entry = f'## {version}\n'
    for level, lines in groups.items():
        if lines:
            entry += f'\n### {LEVELS[level]}\n\n' + ''.join(lines)
    return version, log.replace(f'## {old}\n', f'{entry}\n## {old}\n', 1)


def check_pr(base, version, log, changes):
    old = git('show', f'{base}:VERSION').strip()
    files = set(git('diff', '--name-only', '--no-renames', base, 'HEAD').splitlines())
    pending = set(git('ls-tree', '-r', '--name-only', base, '.changeset').splitlines())
    if version != old:
        originals = {name: git('show', f'{base}:{name}') for name in pending}
        expected = prepare(old, git('show', f'{base}:CHANGELOG.md'), originals)
        if (version, log) != expected or files != pending | {'VERSION', 'CHANGELOG.md'}:
            raise ValueError('版本 PR 只能包含 make version 生成的变更')
    elif pending & files:
        raise ValueError('只有版本 PR 可以修改或移除待发布条目')
    elif any(f.startswith(('clients/', 'server/', 'website/')) for f in files) and not (changes.keys() - pending):
        raise ValueError('产品改动需要新的更新说明，请运行 make changeset')


def notes(version, log):
    _, entry, history = log.split('\n## ', 2)
    body = entry.partition('\n')[2].strip()
    previous = history.splitlines()[0]
    parse(previous)
    repo = os.environ.get('GITHUB_REPOSITORY', 'yuitoTDF/RunMeet')
    url = f'https://github.com/{repo}'
    assets = f'{url}/releases/download/v{version}'
    cert = Path('clients/android/release.sha256').read_text().strip()
    print(f'''{body}

### 下载与升级

- [Windows x64]({assets}/runmeet-{version}-windows-x64.zip)：解压后运行 `RunMeet/RunMeet.exe`，已包含 Java 运行时。
- [Android 10+]({assets}/runmeet-{version}-android.apk)：正式签名 APK，证书 SHA-256 为 `{cert}`。
- 自托管服务端：在附件中选择 Linux、Windows 或 macOS 的 `amd64`（x64）或 `arm64` 版本。升级前请保留 `runmeet-data/`。

```sh
docker pull ghcr.io/{repo.lower()}-server:v{version}
```

下载全部附件后，在同一目录运行 `sha256sum -c SHA256SUMS` 校验文件。

[部署指南]({url}/blob/v{version}/README.md) · [更新日志]({url}/blob/v{version}/CHANGELOG.md) · [查看全部改动]({url}/compare/v{previous}...v{version})''')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('action', choices=['add', 'check', 'version', 'notes'])
    parser.add_argument('--base')
    args = parser.parse_args()
    if args.action == 'add':
        return add()
    version = VERSION.read_text().strip()
    log = LOG.read_text(encoding='utf8')
    changes = {}
    if CHANGES.exists():
        for path in CHANGES.iterdir():
            if path.is_symlink() or not re.fullmatch(r'[a-zA-Z0-9_-]+\.md', path.name):
                raise ValueError(f'无效的 changeset 文件：{path}')
            changes[str(path)] = path.read_text(encoding='utf8')
    new, updated = prepare(version, log, changes)
    if args.base:
        check_pr(args.base, version, log, changes)
    if args.action == 'notes':
        if changes:
            raise ValueError('还有未汇总的 changeset，请先合并版本 PR')
        return notes(version, log)
    if args.action == 'version' and changes:
        VERSION.write_text(new + '\n')
        LOG.write_text(updated, encoding='utf8')
        for name in changes:
            Path(name).unlink()
    print(f'{version} → {new} ({len(changes)} 条变更)')


if __name__ == '__main__':
    try:
        main()
    except ValueError as error:
        raise SystemExit(str(error))
