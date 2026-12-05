import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
MAIN = ROOT / 'app' / 'src' / 'main' / 'AndroidManifest.xml'
ONLINE = ROOT / 'app' / 'src' / 'main' / 'AndroidManifest-online.xml'
NETWORK = {'android.permission.INTERNET', 'android.permission.ACCESS_NETWORK_STATE'}


def normalize(text):
    """去掉注释和联网权限，剩下的两份清单必须一模一样。

    两份清单分别服务默认构建和联网构建，一旦有人只改了一边（比如加了新的 receiver
    或 provider），联网构建就会缺组件，而那是最难在真机上复现的一类问题。
    """
    text = re.sub(r'<!--.*?-->', '', text, flags=re.S)
    kept = []
    for line in text.splitlines():
        match = re.search(r'uses-permission android:name="([^"]+)"', line)
        if match and match.group(1) in NETWORK:
            continue
        kept.append(line.rstrip())
    return '\n'.join(line for line in kept if line.strip())


class UpdateManifestPairTest(unittest.TestCase):
    def test_online_manifest_differs_only_by_network_permissions(self):
        self.assertTrue(MAIN.is_file())
        self.assertTrue(ONLINE.is_file(), '联网构建的清单缺失')
        self.assertEqual(normalize(MAIN.read_text()), normalize(ONLINE.read_text()))

    def test_default_manifest_has_no_network_permission(self):
        text = MAIN.read_text()
        for permission in NETWORK:
            self.assertNotIn(permission, text, f'默认清单不应包含 {permission}')
        self.assertIn('REQUEST_INSTALL_PACKAGES', text)

    def test_online_manifest_declares_network_permissions(self):
        text = ONLINE.read_text()
        for permission in NETWORK:
            self.assertIn(permission, text)

    def test_both_manifests_keep_the_update_file_provider(self):
        for path in (MAIN, ONLINE):
            text = path.read_text()
            self.assertIn('androidx.core.content.FileProvider', text)
            self.assertIn('android.support.FILE_PROVIDER_PATHS', text)


if __name__ == '__main__':
    unittest.main()
