#!/usr/bin/env python3
import re
import os
import sys
from pathlib import Path

version = Path('VERSION').read_text().strip()
changelog = Path('CHANGELOG.md').read_text(encoding='utf8')
heading = f'## {version}'

def section():
    match = re.search(rf'^## {re.escape(version)}\s*\n(.*?)(?=^## |\Z)', changelog, re.M | re.S)
    if not match:
        raise SystemExit(f'CHANGELOG.md 缺少版本 {version} 的章节')
    return match.group(1).strip()

def check():
    if not re.fullmatch(r'(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)', version):
        raise SystemExit('VERSION 不是有效的 SemVer 三段版本')
    body = section()
    if not body or body.startswith('待填写'):
        raise SystemExit(f'CHANGELOG.md 的 {heading} 章节为空')

def notes():
    body = section()
    repository = os.environ.get('GITHUB_REPOSITORY', 'yuitoTDF/RunMeet')
    repo = 'https://github.com/' + repository
    assets = f'{repo}/releases/download/v{version}'
    print(f'''{body}

### 下载与升级

- [Windows x64]({assets}/runmeet-{version}-windows-x64.zip)：解压后运行 `RunMeet/RunMeet.exe`。
- [Android 10+]({assets}/runmeet-{version}-android.apk)：固定签名正式 APK。
- 在附件中选择对应系统和架构的服务端，升级前请保留 `runmeet-data/`。

```sh
docker pull ghcr.io/{repository.lower()}-server:v{version}
```

下载全部附件后运行 `sha256sum -c SHA256SUMS` 校验文件。
''')

if __name__ == '__main__':
    if len(sys.argv) != 2 or sys.argv[1] not in {'check', 'notes'}:
        raise SystemExit('Usage: release-notes.py check|notes')
    check()
    if sys.argv[1] == 'notes':
        notes()
