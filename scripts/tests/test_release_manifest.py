import hashlib
import importlib.util
import json
import pathlib
import tempfile
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location('release_manifest', pathlib.Path(__file__).parents[1] / 'release-manifest.py')
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)

DIGEST = 'b' * 64


class ParseNotesTest(unittest.TestCase):
    def test_prefers_list_items_and_strips_markers(self):
        text = '# 拾账 0.5.114-xeu-V1.0.0\n\n- 新增：更新包导入\n* 修复：搜索口径\n\n正文段落\n'
        self.assertEqual(['新增：更新包导入', '修复：搜索口径'], MODULE.parse_notes(text))

    def test_falls_back_to_body_and_drops_headings(self):
        self.assertEqual(['第一段', '第二段'], MODULE.parse_notes('# 标题\n\n第一段\n第二段\n'))

    def test_caps_entries_and_length(self):
        note = '- ' + 'x' * 400
        parsed = MODULE.parse_notes('\n'.join([note] * 40))
        self.assertEqual(20, len(parsed))
        self.assertEqual(120, len(parsed[0]))
        self.assertTrue(parsed[0].endswith('…'))

    def test_strips_inline_markdown_for_the_dialog(self):
        text = '- **下载有进度了**：显示 `sha256` 与大小\n'
        self.assertEqual(['下载有进度了：显示 sha256 与大小'], MODULE.parse_notes(text))


class BuildManifestTest(unittest.TestCase):
    def manifest(self, **overrides):
        args = dict(version_name='0.5.114-xeu-V1.0.0', version_code=1140000, tag='v0.5.114-xeu-V1.0.0',
                    apk_name='ShiZhang-0.5.114-xeu-V1.0.0-arm64-v8a.apk', apk_size=30123456,
                    apk_sha256=DIGEST, repo='example/shizhang', notes=['新增：更新包导入'])
        args.update(overrides)
        return MODULE.build_manifest(**args)

    def test_url_points_at_the_tagged_release(self):
        url = self.manifest()['apk']['url']
        self.assertEqual('https://github.com/example/shizhang/releases/download/v0.5.114-xeu-V1.0.0/'
                         'ShiZhang-0.5.114-xeu-V1.0.0-arm64-v8a.apk', url)

    def test_only_accepts_production_package(self):
        self.assertEqual('asia.xeu.shizhang', self.manifest()['package'])
        for package in ('net.ankio.ledger', 'asia.xeu.shizhang.deviceqa',
                        'asia.xeu.shizhang.deviceqa.test', 'other.package', None):
            with self.subTest(package=package):
                with self.assertRaisesRegex(ValueError, 'package'):
                    self.manifest(package=package)
                with self.assertRaisesRegex(ValueError, 'package'):
                    MODULE.validate_manifest(dict(self.manifest(), package=package))

    def test_requires_an_explicit_independent_channel(self):
        for repo in (None, 'zxbdzh/huayoupu-ledger'):
            with self.assertRaises(ValueError):
                self.manifest(repo=repo)
        with self.assertRaises(ValueError):
            self.manifest(apk_url='https://mirror.example/github.com/zxbdzh/huayoupu-ledger/releases/x.apk')

    def test_rejects_uppercase_digest_because_the_app_compares_lowercase(self):
        with self.assertRaises(ValueError):
            self.manifest(apk_sha256='A' * 64)

    def test_rejects_short_or_missing_tag_prefix(self):
        with self.assertRaises(ValueError):
            self.manifest(tag='0.5.114-xeu-V1.0.0')

    def test_rejects_non_positive_size_and_code(self):
        for field in ({'apk_size': 0}, {'version_code': 0}):
            with self.assertRaises(ValueError):
                self.manifest(**field)

    def test_validate_accepts_generated_document(self):
        document = self.manifest()
        self.assertIs(document, MODULE.validate_manifest(document))


class BuildInfoTest(unittest.TestCase):
    @patch('subprocess.check_output', return_value='asia.xeu.shizhang\n')
    def test_manifest_matches_the_apk_on_disk(self, application_id):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            apk = root / 'ShiZhang-0.5.114-xeu-V1.0.0-arm64-v8a.apk'
            apk.write_bytes(b'not really an apk, but the hash is what matters here')
            digest = hashlib.sha256(apk.read_bytes()).hexdigest()
            (root / 'build-info.json').write_text(json.dumps({
                'package': 'asia.xeu.shizhang', 'version': '0.5.114-xeu-V1.0.0',
                'versionCode': 1140000, 'filename': apk.name, 'sha256': digest, 'signed': True,
            }), encoding='utf-8')
            manifest = MODULE.manifest_from_build_info(root / 'build-info.json', None, repo='example/shizhang')
            self.assertEqual(digest, manifest['apk']['sha256'])
            self.assertEqual(apk.stat().st_size, manifest['apk']['size'])
            self.assertEqual('v0.5.114-xeu-V1.0.0', manifest['tag'])
            application_id.return_value = 'asia.xeu.shizhang.deviceqa\n'
            with self.assertRaisesRegex(ValueError, 'package'):
                MODULE.manifest_from_build_info(root / 'build-info.json', None, repo='example/shizhang')

    def test_rejects_missing_and_wrong_build_info_package(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / 'build-info.json'
            for info in ({}, {'package': 'net.ankio.ledger'}, {'package': 'asia.xeu.shizhang.deviceqa'}):
                path.write_text(json.dumps(info), encoding='utf-8')
                with self.assertRaisesRegex(ValueError, 'package'):
                    MODULE.manifest_from_build_info(path, None, repo='example/shizhang')

    def test_refuses_when_apk_hash_no_longer_matches(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            apk = root / 'x.apk'
            apk.write_bytes(b'first')
            (root / 'build-info.json').write_text(json.dumps({
                'package': 'asia.xeu.shizhang', 'version': '0.5.114-xeu-V1.0.0',
                'versionCode': 1140000, 'filename': apk.name, 'sha256': hashlib.sha256(b'other').hexdigest(),
            }), encoding='utf-8')
            with self.assertRaises(SystemExit):
                MODULE.manifest_from_build_info(root / 'build-info.json', None, repo='example/shizhang')


if __name__ == '__main__':
    unittest.main()
