#!/usr/bin/env python3
"""生成和应用内更新共用的 update.json。

拾账需要显式指定独立发布地址。

清单里只放判断要不要更新（versionCode）、校验下载完整性（sha256/size）和展示说明
（notes）需要的东西。真伪不靠清单：Android 安装器会拒绝签名不一致的升级包。
"""

import argparse
import datetime
import hashlib
import json
import pathlib
import re
import subprocess
import sys
from urllib.parse import unquote, urlsplit

SCHEMA = 'huayoupu.update'
PACKAGE = 'asia.xeu.shizhang'
SHA256 = re.compile(r'^[0-9a-f]{64}$')


def require_package(package):
    if package != PACKAGE:
        raise ValueError(f'package 必须是 {PACKAGE}')


def check_apk_package(apk):
    package = subprocess.check_output(['apkanalyzer', 'manifest', 'application-id', str(apk)], text=True)
    require_package(package.strip())


def check_url(url):
    if not isinstance(url, str) or not url.startswith('https://') or not urlsplit(url).hostname:
        raise ValueError('apk.url 必须是 https 地址')
    if not url.endswith('.apk'):
        raise ValueError('apk.url 必须指向 .apk')
    if re.search(r'/huayoupu-ledger(?:/|$)', unquote(url), re.I):
        raise ValueError('拾账不能使用旧版发布渠道')


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, 'rb') as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b''):
            digest.update(chunk)
    return digest.hexdigest()


def clean_note(text):
    """去掉 markdown 标记并压成一行：弹窗里是纯文本，`**加粗**` 只会变成星号。"""
    text = re.sub(r'[*`_]{1,3}', '', text)
    text = ' '.join(text.split())
    return text.strip(' -—·')


def parse_notes(text, limit=20, max_chars=120):
    """把 RELEASE_NOTES.md 压成一条条要点。

    优先取列表项（`- ` / `* `），因为那是发布说明里真正的变更条目；没有列表时
    退化成正文段落。两边都去掉 markdown 标记，超长截断加省略号。
    """
    notes = []
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith(('- ', '* ')):
            note = clean_note(stripped[2:])
            if note:
                notes.append(note if len(note) <= max_chars else note[:max_chars - 1] + '…')
    if not notes:
        for line in text.splitlines():
            stripped = line.strip()
            if not stripped or stripped.startswith('#'):
                continue
            note = clean_note(stripped)
            if note:
                notes.append(note if len(note) <= max_chars else note[:max_chars - 1] + '…')
    return notes[:limit]


def build_manifest(*, version_name, version_code, tag, apk_name, apk_size, apk_sha256,
                   notes, repo=None, channel='stable', min_sdk=30,
                   published_at=None, package=PACKAGE, apk_url=None):
    version_code = int(version_code)
    if version_code <= 0:
        raise ValueError(f'versionCode 必须为正整数：{version_code}')
    if not SHA256.match(apk_sha256):
        raise ValueError(f'sha256 不是 64 位小写十六进制：{apk_sha256}')
    if int(apk_size) <= 0:
        raise ValueError('安装包大小必须为正数')
    if not tag.startswith('v'):
        raise ValueError(f'tag 必须以 v 开头：{tag}')
    require_package(package)
    if not apk_url and not repo:
        raise ValueError('必须指定拾账独立仓库或 APK 地址')
    if repo and not re.fullmatch(r'[\w.-]+/[\w.-]+', repo):
        raise ValueError('仓库格式必须为 owner/repo')
    url = apk_url or f'https://github.com/{repo}/releases/download/{tag}/{apk_name}'
    check_url(url)
    return {
        'schema': SCHEMA,
        'channel': channel,
        'package': package,
        'versionCode': version_code,
        'versionName': version_name,
        'tag': tag,
        'publishedAt': published_at or datetime.datetime.now(datetime.timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ'),
        'minSdk': int(min_sdk),
        'apk': {'url': url, 'size': int(apk_size), 'sha256': apk_sha256},
        'notes': list(notes),
    }


def validate_manifest(document):
    if document.get('schema') != SCHEMA:
        raise ValueError(f'schema 必须是 {SCHEMA}')
    if not isinstance(document.get('versionCode'), int) or document['versionCode'] <= 0:
        raise ValueError('versionCode 缺失或非法')
    apk = document.get('apk') or {}
    require_package(document.get('package'))
    check_url(apk.get('url'))
    if not SHA256.match(str(apk.get('sha256', ''))):
        raise ValueError('apk.sha256 非法')
    if not isinstance(apk.get('size'), int) or apk['size'] <= 0:
        raise ValueError('apk.size 非法')
    notes = document.get('notes')
    if not isinstance(notes, list) or any(not isinstance(item, str) for item in notes):
        raise ValueError('notes 必须是字符串数组')
    return document


def manifest_from_build_info(build_info_path, notes_path, *, repo=None, channel='stable', min_sdk=30,
                             apk_url=None):
    build_info_path = pathlib.Path(build_info_path)
    info = json.loads(build_info_path.read_text(encoding='utf-8'))
    require_package(info.get('package'))
    apk = build_info_path.parent / info['filename']
    if not apk.is_file():
        raise SystemExit(f'找不到 build-info.json 里记录的 APK：{apk}')
    actual = sha256_of(apk)
    if actual != info['sha256']:
        raise SystemExit(f'APK 校验值和 build-info.json 不一致：{actual}')
    check_apk_package(apk)
    notes = parse_notes(pathlib.Path(notes_path).read_text(encoding='utf-8')) if notes_path else []
    return validate_manifest(build_manifest(
        version_name=info['version'],
        version_code=info['versionCode'],
        tag=f"v{info['version']}",
        apk_name=info['filename'],
        apk_size=apk.stat().st_size,
        apk_sha256=actual,
        notes=notes,
        repo=repo,
        channel=channel,
        min_sdk=min_sdk,
        package=info['package'],
        apk_url=apk_url,
    ))


def main(argv=None):
    parser = argparse.ArgumentParser(description='生成或校验拾账的 update.json')
    parser.add_argument('--build-info', help='CI 写的 build-info.json；给出后版本号、文件名、sha256 都从它读')
    parser.add_argument('--apk', help='直接指定 APK（与 --version-name/--version-code 一起用）')
    parser.add_argument('--version-name')
    parser.add_argument('--version-code', type=int)
    parser.add_argument('--tag', help='默认 v{versionName}')
    parser.add_argument('--notes', help='RELEASE_NOTES.md；取其中的列表项')
    parser.add_argument('--repo', help='拾账独立发布仓库 owner/repo')
    parser.add_argument('--channel', default='stable')
    parser.add_argument('--min-sdk', type=int, default=30)
    parser.add_argument('--out', help='输出路径；省略则打印到标准输出')
    parser.add_argument('--apk-url', help='覆盖清单里的 APK 地址（给国内镜像用，必须 https + .apk）')
    parser.add_argument('--check', help='只校验已有的 update.json')
    args = parser.parse_args(argv)

    if args.check:
        document = json.loads(pathlib.Path(args.check).read_text(encoding='utf-8'))
        validate_manifest(document)
        print(f"OK {args.check}: {document['versionName']} ({document['versionCode']}) {document['apk']['sha256'][:12]}…")
        return 0

    if args.build_info:
        document = manifest_from_build_info(args.build_info, args.notes, repo=args.repo,
                                           channel=args.channel, min_sdk=args.min_sdk,
                                           apk_url=args.apk_url)
    else:
        if not (args.apk and args.version_name and args.version_code):
            parser.error('需要 --build-info，或者同时给出 --apk/--version-name/--version-code')
        apk = pathlib.Path(args.apk)
        check_apk_package(apk)
        notes = parse_notes(pathlib.Path(args.notes).read_text(encoding='utf-8')) if args.notes else []
        document = validate_manifest(build_manifest(
            version_name=args.version_name,
            version_code=args.version_code,
            tag=args.tag or f'v{args.version_name}',
            apk_name=apk.name,
            apk_size=apk.stat().st_size,
            apk_sha256=sha256_of(apk),
            notes=notes,
            repo=args.repo,
            apk_url=args.apk_url,
            channel=args.channel,
            min_sdk=args.min_sdk,
        ))

    text = json.dumps(document, ensure_ascii=False, indent=2) + '\n'
    if args.out:
        pathlib.Path(args.out).write_text(text, encoding='utf-8')
        print(f"wrote {args.out}: {document['versionName']} ({document['versionCode']})")
    else:
        sys.stdout.write(text)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
