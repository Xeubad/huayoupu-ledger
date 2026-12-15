"""离线回归。所有 APK、证书和载荷均为公开合成材料。"""
import base64
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import ssl
import subprocess
import sys
import tempfile
import unittest
from datetime import datetime, timezone
from unittest.mock import Mock, patch

ROOT = Path(__file__).resolve().parents[2]
SAMPLES = ROOT / 'app/src/test/resources/update-manifest'
SPEC = importlib.util.spec_from_file_location('shizhang_update_manifest', ROOT / 'scripts/shizhang-update-manifest.py')
manifest = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = manifest
SPEC.loader.exec_module(manifest)

REPOSITORY = 'ExampleOrg/synthetic-ledger'
NOW = datetime(2030, 1, 1, tzinfo=timezone.utc)
ASSET = 'synthetic.apk'
ASSET_PATH = '/github-production-release-asset-2e65be/12345678/429bbafe-a72f-4dc4-821c-f1b4c77c69a5'
NOTES = '合成发布说明\n修复示例问题。'
SIGNER = ROOT / 'scripts/shizhang-update-manifest.py'


class ProductionCliTests(unittest.TestCase):
    def test_production_cli_exposes_no_fingerprint_or_tool_overrides(self):
        common = ['--apk', 'other.apk', '--version-name', '2.9.0', '--version-code', '20900000',
                  '--apk-sha256', 'a' * 64, '--sequence', '1', '--expires-at', '2030-01-02T00:00:00Z',
                  '--release-notes-file', 'notes.txt', '--first-release']
        for command, extra in (('sign', ['--output', str(SIGNER)]), ('dry-run', [])):
            for option, value in (('--apk-cert-sha256', 'b' * 64), ('--android-build-tools', '/tmp/fake-sdk'),
                                  ('--java', '/tmp/fake-java'), ('--openssl', '/tmp/fake-openssl')):
                with self.subTest(command=command, option=option):
                    result = subprocess.run([sys.executable, '-IB', SIGNER, command, *common, *extra, option, value],
                                            capture_output=True, text=True)
                    self.assertEqual(result.returncode, 2)
                    self.assertIn(f'unrecognized arguments: {option}', result.stderr)

    def test_sign_rejects_caller_supplied_asset_path(self):
        result = subprocess.run([sys.executable, '-IB', SIGNER, 'sign', '--apk', 'other.apk',
                                 '--version-name', '2.9.0', '--version-code', '20900000', '--apk-sha256', 'a' * 64,
                                 '--sequence', '1', '--expires-at', '2030-01-02T00:00:00Z', '--first-release',
                                 '--output', SIGNER, '--release-notes-file', 'notes.txt', '--asset-path', ASSET_PATH],
                                capture_output=True, text=True)
        self.assertEqual(result.returncode, 2)
        self.assertIn('unrecognized arguments: --asset-path', result.stderr)


class OfficialRedirectTests(unittest.TestCase):
    url = f'https://github.com/{manifest.REPOSITORY}/releases/download/v2.0.0/synthetic.apk'
    location = 'https://release-assets.githubusercontent.com' + ASSET_PATH + '?sig=SYNTHETIC_ONLY'

    def setUp(self):
        tls = patch.object(manifest.ssl, 'SSLContext', autospec=True)
        self.tls = tls.start()
        self.addCleanup(tls.stop)

    def connection(self, http, status=302, locations=None):
        response = Mock(status=status)
        response.headers.get_all.return_value = [self.location] if locations is None else locations
        connection = http.return_value
        connection.getresponse.return_value = response
        return connection, response

    def test_single_302_extracts_only_raw_path_without_following_or_reading_body(self):
        with patch('http.client.HTTPSConnection') as http:
            connection, response = self.connection(http)
            self.assertEqual(manifest.resolve_github_asset_path(self.url), ASSET_PATH)
        self.tls.assert_called_once_with(ssl.PROTOCOL_TLS_CLIENT)
        self.tls.return_value.load_verify_locations.assert_called_once_with(cafile=manifest.GITHUB_CA_FILE)
        http.assert_called_once_with('github.com', timeout=10, context=self.tls.return_value)
        connection.request.assert_called_once_with('GET', self.url.removeprefix('https://github.com'),
                                                   headers={'User-Agent': 'Shizhang-Update-Signer/1'})
        response.headers.get_all.assert_called_once_with('Location')
        response.read.assert_not_called()
        connection.close.assert_called_once_with()

    def test_rejects_other_origin_before_connecting(self):
        with patch('http.client.HTTPSConnection') as http, self.assertRaises(manifest.ManifestError):
            manifest.resolve_github_asset_path(self.url.replace('/v2.0.0/', '/latest/'))
        http.assert_not_called()

    def test_rejects_ambiguous_or_unsafe_redirect_without_exposing_query(self):
        other_domain = self.location.replace('release-assets.githubusercontent.com', 'elsewhere.example')
        for status, locations in (
            (200, [self.location]), (301, [self.location]), (307, [self.location]), (404, [self.location]),
            (302, []), (302, [self.location, self.location]), (302, [other_domain]),
            (302, [self.location.replace('https:', 'http:')]), (302, [self.location.removeprefix('https:')]),
            (302, [self.location.replace('https://', 'https://user@')]),
            (302, [self.location.replace('.com/', '.com:443/')]), (302, [self.location + '#fragment']),
            (302, [self.location.replace('429b', '%3429b')]), (302, [self.location + '%GG']),
            (302, [self.location.replace('429b', '\n429b')]), (302, [' ' + self.location]),
        ):
            with self.subTest(status=status, locations=locations), patch('http.client.HTTPSConnection') as http:
                self.connection(http, status, locations)
                with self.assertRaises(manifest.ManifestError) as failure:
                    manifest.resolve_github_asset_path(self.url)
                self.assertNotIn('SYNTHETIC_ONLY', str(failure.exception))

    def test_official_objects_host_and_unsuffixed_namespace(self):
        with patch('http.client.HTTPSConnection') as http:
            path = '/github-production-release-asset/1/object._~-'
            self.connection(http, locations=['https://objects.githubusercontent.com' + path + '?sig=SYNTHETIC_ONLY'])
            self.assertEqual(manifest.resolve_github_asset_path(self.url), path)

    def test_network_exception_does_not_expose_details(self):
        with patch('http.client.HTTPSConnection', side_effect=TimeoutError(self.location)):
            with self.assertRaises(manifest.ManifestError) as failure:
                manifest.resolve_github_asset_path(self.url)
        self.assertNotIn('SYNTHETIC_ONLY', str(failure.exception))

    def test_missing_ca_bundle_stops_before_connecting(self):
        self.tls.return_value.load_verify_locations.side_effect = FileNotFoundError('SYNTHETIC_ONLY')
        with patch('http.client.HTTPSConnection') as http, self.assertRaises(manifest.ManifestError) as failure:
            manifest.resolve_github_asset_path(self.url)
        http.assert_not_called()
        self.assertNotIn('SYNTHETIC_ONLY', str(failure.exception))

    def test_production_preflight_checks_local_apk_before_resolving_fixed_asset(self):
        args = ('synthetic.apk', '2.0.0', 20000000, 'a' * 64, 1, '2030-01-02T00:00:00Z', None, NOW)
        with patch.object(manifest.AndroidTools, 'production'), \
                patch.object(manifest, 'inspect_apk') as inspect, \
                patch.object(manifest, 'resolve_github_asset_path', return_value=ASSET_PATH) as resolve:
            calls = Mock()
            calls.attach_mock(inspect, 'inspect')
            calls.attach_mock(resolve, 'resolve')
            inspect.side_effect = manifest.ManifestError('合成 APK 验收失败')
            with self.assertRaises(manifest.ManifestError):
                manifest.prepare_production_release(*args, release_notes=NOTES, online=True)
            resolve.assert_not_called()

            inspect.side_effect = None
            inspect.return_value = manifest.ApkIdentity(42, 'a' * 64)
            offline = json.loads(manifest.prepare_production_release(*args, release_notes=NOTES))
            self.assertNotIn('assetPath', offline)
            self.assertEqual(offline['releaseNotes'], NOTES)
            resolve.assert_not_called()

            calls.reset_mock()
            online = json.loads(manifest.prepare_production_release(*args, release_notes=NOTES, online=True))
            self.assertEqual([call[0] for call in calls.mock_calls], ['inspect', 'resolve'])
            resolve.assert_called_once_with(self.url)
            self.assertEqual(online, dict(offline, assetPath=ASSET_PATH))


def encode(value):
    return json.dumps(value, ensure_ascii=False, separators=(',', ':')).encode('utf-8')


class ManifestTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.crypto = manifest.OpenSSL.from_path(os.environ.get('SHIZHANG_TEST_OPENSSL', '/usr/bin/openssl'))
        cls.key = (SAMPLES / 'test-public.der').read_bytes()
        cls.raw = (SAMPLES / 'payload.json').read_bytes()
        cls.valid = (SAMPLES / 'valid.json').read_bytes()
        cls.ephemeral = cls.crypto.run(['ecparam', '-name', 'prime256v1', '-genkey', '-noout'])
        cls.ephemeral_public = cls.crypto.run(['pkey', '-pubout', '-outform', 'DER'], cls.ephemeral)

    def verify(self, envelope, *, key=None, now=NOW):
        return manifest.verify(envelope, self.key if key is None else key, self.crypto, REPOSITORY, now)

    def sign(self, payload):
        with manifest.pipe_bytes(self.ephemeral) as key_fd:
            signature = self.crypto.run(['dgst', '-sha256', '-sign', manifest.fd_path(key_fd)], payload,
                                        pass_fds=(key_fd,))
        return manifest.wrap(payload, signature)

    def test_shared_golden_preserves_original_bytes(self):
        accepted = self.verify(self.valid)
        self.assertEqual(accepted.raw, self.raw)
        self.assertEqual(accepted.digest, hashlib.sha256(self.raw).hexdigest())
        self.assertEqual(accepted.fields['versionName'], '2.9.0')
        self.assertNotEqual(encode(json.loads(self.raw)), self.raw)
        self.assertEqual(self.verify(self.sign(self.raw), key=self.ephemeral_public).raw, self.raw)

    def test_tamper_wrong_key_expired_and_bad_der_are_rejected(self):
        for name in ('tampered.json', 'wrong-key.json', 'expired.json', 'invalid-der.json'):
            with self.subTest(name=name), self.assertRaises(manifest.ManifestError):
                self.verify((SAMPLES / name).read_bytes())
        with self.assertRaises(manifest.ManifestError):
            self.verify(self.valid, key=b'')
        with self.assertRaises(manifest.ManifestError):
            self.verify(self.valid, now=datetime(2030, 1, 2, tzinfo=timezone.utc))

    def test_envelope_rejects_duplicates_unknown_fields_and_noncanonical_base64(self):
        outer = json.loads(self.valid)
        for bad in (
            b'\xef\xbb\xbf' + self.valid, self.valid + b' trailing', b'x' * (16 * 1024 + 1),
            encode(dict(outer, extra=False)), encode(dict(outer, payload=3)),
            encode(dict(outer, payload=outer['payload'].rstrip('=') + '=' * 4)),
            encode(dict(outer, signature=outer['signature'] + '\n')),
            b'{"payload":"duplicate",' + self.valid.lstrip()[1:],
        ):
            with self.subTest(prefix=bad[:48]), self.assertRaises(manifest.ManifestError):
                self.verify(bad)

    def test_correct_signature_does_not_bypass_payload_contract(self):
        fields = dict(json.loads(self.raw), assetPath=ASSET_PATH, releaseNotes=NOTES)
        variants = [
            dict(schemaVersion=2), dict(sequence=True), dict(sequence=2**63), dict(sequence=1.0),
            dict(versionCode=-1), dict(versionName='2.9'), dict(tag='latest'), dict(packageName='asia.xeu.shizhang.deviceqa'),
            dict(channel='latest'), dict(expiresAt='2030-01-02T00:00:00+00:00'),
            dict(sizeBytes=128*1024*1024 + 1), dict(sha256='A'*64), dict(extra='x'),
        ]
        prefix = f'https://github.com/{REPOSITORY}/releases/download/'
        variants += [dict(assetUrl=url) for url in (
            prefix + 'v2.9.0/../synthetic.apk', prefix + 'v2.9.0/%73ynthetic.apk',
            prefix + 'v2.9.0/synthetic.apk?x=1', prefix + 'latest/synthetic.apk',
            prefix.replace(REPOSITORY, 'ExampleOrg/other-ledger') + 'v2.9.0/synthetic.apk',
        )]
        invalid = [encode(dict(fields, **variant)) for variant in variants]
        invalid += [b'\xef\xbb\xbf' + self.raw, self.raw + b'\xff', self.raw + b' ' * 8192,
                    b'{"sequence":11,' + self.raw.lstrip()[1:], encode(fields).replace(b'"sequence":11', b'"sequence":11e0')]
        for bad in invalid:
            with self.subTest(prefix=bad[:72]):
                signed = self.sign(bad)
                with self.assertRaises(manifest.ManifestError):
                    self.verify(signed, key=self.ephemeral_public)

    def test_new_fields_are_required_and_strictly_validated(self):
        fields = dict(json.loads(self.raw), assetPath=ASSET_PATH, releaseNotes=NOTES)
        self.assertEqual(manifest.parse_payload(encode(fields), REPOSITORY)[0], fields)
        for name in ('assetPath', 'releaseNotes'):
            missing = dict(fields)
            del missing[name]
            with self.subTest(missing=name), self.assertRaises(manifest.ManifestError):
                self.verify(self.sign(encode(missing)), key=self.ephemeral_public)
        for bad in (
            None, 3, '', 'https://release-assets.githubusercontent.com' + ASSET_PATH, ASSET_PATH + '?token=1',
            ASSET_PATH + '#anchor', ASSET_PATH.replace('/12345678/', '//'), ASSET_PATH + '/extra',
            ASSET_PATH.replace('/12345678/', '/item/'), ASSET_PATH.replace('429b', '%3429b'),
            ASSET_PATH.rsplit('/', 1)[0] + '/.', ASSET_PATH.rsplit('/', 1)[0] + '/..',
        ):
            with self.subTest(assetPath=bad), self.assertRaises(manifest.ManifestError):
                manifest.parse_payload(encode(dict(fields, assetPath=bad)), REPOSITORY)
        for bad in (None, 9, '', ' \t\n\u3000', 'a' * 2001, '😀' * 1000 + 'a', '\ud800', 'a\x00', 'a\x85', 'a\x7f'):
            with self.subTest(releaseNotes=repr(bad)[:28]), self.assertRaises(manifest.ManifestError):
                raw = json.dumps(dict(fields, releaseNotes=bad), ensure_ascii=True).encode('utf-8')
                manifest.parse_payload(raw, REPOSITORY)

    def test_release_notes_utf16_limit_fits_payload_as_utf8(self):
        fields = dict(json.loads(self.raw), assetPath=ASSET_PATH)
        for text in ('账' * 2000, '😀' * 1000, '😀' * 999 + '账本'):
            with self.subTest(suffix=text[-2:]):
                raw = manifest.pack_json(dict(fields, releaseNotes=text))
                self.assertLessEqual(len(raw), 8192)
                self.assertEqual(self.verify(self.sign(raw), key=self.ephemeral_public).fields['releaseNotes'], text)

    def test_checkpoint_and_release_monotonicity(self):
        base = self.verify(self.valid)
        self.verify(self.valid).accept_after(base)
        for name in ('sequence-rollback.json', 'version-rollback.json', 'same-sequence.json'):
            with self.subTest(name=name), self.assertRaises(manifest.ManifestError):
                self.verify((SAMPLES / name).read_bytes()).accept_after(base)
        with self.assertRaises(manifest.ManifestError):
            manifest.check_release(base.fields, base)
        manifest.check_release(dict(base.fields, sequence=12, expiresAt='2030-01-03T00:00:00Z'), base)
        with self.assertRaises(manifest.ManifestError):
            manifest.check_release(dict(base.fields, sequence=12, sha256='f'*64), base)
        with self.assertRaises(manifest.ManifestError):
            manifest.check_release(dict(base.fields, sequence=12, expiresAt='2030-01-03T00:00:00Z',
                                        assetPath=ASSET_PATH + '-replacement'), base)


@unittest.skipUnless(os.environ.get('SHIZHANG_TEST_BUILD_TOOLS') and os.environ.get('SHIZHANG_TEST_JAVA')
                     and os.environ.get('SHIZHANG_TEST_ANDROID_JAR'), '需本机 Android SDK/JDK 运行合成 APK 验收')
class ApkTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.sdk = Path(os.environ['SHIZHANG_TEST_BUILD_TOOLS'])
        cls.java = Path(os.environ['SHIZHANG_TEST_JAVA'])
        cls.android_jar = Path(os.environ['SHIZHANG_TEST_ANDROID_JAR'])
        cls.work = Path(tempfile.mkdtemp(prefix='shizhang-synthetic-apk-'))
        cls.keystore = cls.work / 'synthetic.p12'
        cls.run_tool(cls.java.parent / 'keytool', '-genkeypair', '-keyalg', 'EC', '-groupname', 'secp256r1',
                     '-alias', 'synthetic', '-dname', 'CN=Public Synthetic Fixture', '-validity', '3650',
                     '-keystore', cls.keystore, '-storepass', 'synthetic-public-test')
        certificate = cls.run_tool(cls.java.parent / 'keytool', '-exportcert', '-alias', 'synthetic',
                                   '-keystore', cls.keystore, '-storepass', 'synthetic-public-test')
        cls.fingerprint = hashlib.sha256(certificate).hexdigest()
        cls.tools = manifest.AndroidTools.from_paths(cls.sdk, cls.java)

    @staticmethod
    def run_tool(*args):
        return subprocess.run(list(map(str, args)), stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True).stdout

    def apk(self, name, package='asia.xeu.shizhang', attribute='', sign=True):
        xml = self.work / (name + '.xml')
        xml.write_text(f'''<manifest xmlns:android="http://schemas.android.com/apk/res/android"
            package="{package}" android:versionCode="20900000" android:versionName="2.9.0">
            <uses-sdk android:minSdkVersion="30" android:targetSdkVersion="35"/>
            <application {attribute}/></manifest>''')
        apk = self.work / (name + '.apk')
        self.run_tool(self.sdk / 'aapt2', 'link', '-I', self.android_jar, '--manifest', xml, '-o', apk)
        if not sign:
            return apk
        signed = self.work / (name + '-signed.apk')
        self.run_tool(self.java, '-jar', self.sdk / 'lib/apksigner.jar', 'sign', '--ks', self.keystore,
                      '--ks-pass', 'pass:synthetic-public-test', '--v4-signing-enabled', 'false', '--out', signed, apk)
        return signed

    def test_actual_signed_apk_identity_hash_and_manifest(self):
        apk = self.apk('valid')
        fields = manifest.inspect_apk(apk, '2.9.0', 20900000, self.fingerprint, self.tools)
        blob = apk.read_bytes()
        self.assertEqual(fields.size, len(blob))
        self.assertEqual(fields.sha256, hashlib.sha256(blob).hexdigest())
        with self.assertRaises(manifest.ManifestError):
            manifest.inspect_apk(apk, '2.9.0', 20900000, '0'*64, self.tools)
        with self.assertRaises(manifest.ManifestError):
            manifest.inspect_apk(apk, '2.9.1', 20900001, self.fingerprint, self.tools)
        crypto = manifest.OpenSSL.from_path(os.environ.get('SHIZHANG_TEST_OPENSSL', '/usr/bin/openssl'))
        private = crypto.run(['ecparam', '-name', 'prime256v1', '-genkey', '-noout'])
        key = crypto.run(['pkey', '-pubout', '-outform', 'DER'], private)

        def sign(payload):
            with manifest.pipe_bytes(private) as key_fd:
                return crypto.run(['dgst', '-sha256', '-sign', manifest.fd_path(key_fd)], payload, pass_fds=(key_fd,))

        with self.assertRaisesRegex(manifest.ManifestError, 'APK SHA-256 与已核实的发布产物不一致'):
            manifest.prepare_release(apk, '2.9.0', 20900000, self.fingerprint, '0' * 64, self.tools, 1,
                                     '2030-01-02T00:00:00Z', None, REPOSITORY, NOW, release_notes=NOTES)
        raw = manifest.prepare_release(apk, '2.9.0', 20900000, self.fingerprint, fields.sha256, self.tools, 1,
                                       '2030-01-02T00:00:00Z', None, REPOSITORY, NOW, release_notes=NOTES,
                                       resolve_asset_path=lambda _: ASSET_PATH)
        envelope = manifest.wrap(raw, sign(raw))
        accepted = manifest.verify(envelope, key, crypto, REPOSITORY, NOW)
        self.assertEqual(accepted.fields['sha256'], fields.sha256)
        self.assertEqual(accepted.fields['sizeBytes'], fields.size)
        self.assertTrue(accepted.fields['assetUrl'].endswith('/v2.9.0/valid-signed.apk'))
        self.assertEqual(accepted.fields['assetPath'], ASSET_PATH)
        self.assertEqual(accepted.fields['releaseNotes'], NOTES)

    def test_reject_wrong_package_debug_test_only_unsigned_and_damaged(self):
        for apk in (self.apk('qa', package='asia.xeu.shizhang.deviceqa'),
                    self.apk('old', package='net.ankio.ledger'),
                    self.apk('debug', attribute='android:debuggable="true"'),
                    self.apk('test', attribute='android:testOnly="true"'), self.apk('unsigned', sign=False)):
            with self.subTest(apk=apk.name), self.assertRaises(manifest.ManifestError):
                manifest.inspect_apk(apk, '2.9.0', 20900000, self.fingerprint, self.tools)
        damaged = self.apk('damaged')
        with damaged.open('r+b') as handle:
            handle.seek(40)
            handle.write(b'damaged')
        with self.assertRaises(manifest.ManifestError):
            manifest.inspect_apk(damaged, '2.9.0', 20900000, self.fingerprint, self.tools)

    def test_production_preflight_rejects_self_reported_certificate_and_forged_apk(self):
        signed = self.apk('self-reported')
        forged = self.apk('forged', sign=False)
        with patch.object(manifest.AndroidTools, 'production', return_value=self.tools), patch.dict(os.environ, {
            'SHIZHANG_APK_CERT_SHA256': self.fingerprint,
            'SHIZHANG_TEST_APK_CERT_SHA256': self.fingerprint,
        }):
            for apk, reason in ((signed, '签名证书不匹配'), (forged, '校验或操作失败')):
                with self.subTest(apk=apk.name), self.assertRaisesRegex(manifest.ManifestError, reason):
                    manifest.prepare_production_release(apk, '2.9.0', 20900000,
                        hashlib.sha256(apk.read_bytes()).hexdigest(), 1, '2030-01-02T00:00:00Z', None, NOW,
                        release_notes=NOTES)


class VaultTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        spec = importlib.util.spec_from_file_location('shizhang_update_key', ROOT / 'scripts/shizhang_update_key.py')
        cls.vault = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.vault)
        cls.crypto = manifest.OpenSSL.from_path(os.environ.get('SHIZHANG_TEST_OPENSSL', '/usr/bin/openssl'))

    @unittest.skipUnless(os.environ.get('SHIZHANG_TEST_OPENSSL'), '需 OpenSSL 3 验证 PKCS#8 加密往返')
    def test_encrypted_backup_recovery_and_signing_use_private_pipes(self):
        directory = Path(tempfile.mkdtemp(prefix='shizhang-synthetic-vault-')).resolve()
        private = directory / 'key.pem'
        backup = directory / 'backup.pem'
        password = b'public-synthetic-passphrase-for-vault'
        encrypted, public = self.vault.generate(self.crypto, password)
        self.assertNotIn(b'BEGIN PRIVATE KEY', encrypted)
        manifest.create_exclusive(private, encrypted, 0o600)
        manifest.create_exclusive(backup, encrypted, 0o600)
        self.vault.check_copies(self.crypto, directory, private, backup, password, public)
        challenge = b'SHIZHANG-TEST\0\xffsynthetic'
        with self.vault.private_file(private, directory) as key_fd:
            signature = self.vault.sign_bytes(self.crypto, key_fd, password, challenge)
        self.crypto.verify(public, challenge, signature)
        with self.assertRaises(manifest.ManifestError):
            self.vault.check_copies(self.crypto, directory, private, backup, b'wrong-password', public)
        with self.assertRaises(manifest.ManifestError):
            self.vault.check_copies(self.crypto, directory, private, backup, password, (SAMPLES / 'test-public.der').read_bytes())
        backup.chmod(0o644)
        with self.assertRaises(manifest.ManifestError):
            self.vault.check_copies(self.crypto, directory, private, backup, password, public)
        backup.chmod(0o600)
        self.assertRaises(FileExistsError, manifest.create_exclusive, private, b'must not overwrite', 0o600)


if __name__ == '__main__':
    unittest.main()
