#!/usr/bin/env python3
"""创建公开合成验签样例。只接受空目录，不使用生产公钥或 Keychain。"""
import argparse
import base64
import importlib.util
import json
from pathlib import Path
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--openssl', required=True)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    script = Path(__file__).resolve().with_name('shizhang-update-manifest.py')
    spec = importlib.util.spec_from_file_location('shizhang_update_manifest', script)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    output = args.output.resolve()
    if output.exists() and any(output.iterdir()):
        parser.error('样例目录必须为空')
    output.mkdir(parents=True, exist_ok=True)
    crypto = module.OpenSSL.from_path(args.openssl)
    key = crypto.run(['ecparam', '-name', 'prime256v1', '-genkey', '-noout'])
    public = crypto.run(['pkey', '-pubout', '-outform', 'DER'], key)
    module.create_exclusive(output / 'test-public.der', public)
    payload = '''{
  "channel": "shizhang-stable", "schemaVersion": 1,
  "packageName": "asia.xeu.shizhang", "sequence": 11,
  "versionCode": 20900000, "versionName": "2.9.0", "tag": "v2.9.0",
  "assetUrl": "https://github.com/ExampleOrg/synthetic-ledger/releases/download/v2.9.0/synthetic.apk",
  "assetPath": "/github-production-release-asset-2e65be/12345678/429bbafe-a72f-4dc4-821c-f1b4c77c69a5",
  "releaseNotes": "合成发布说明\\n修复示例问题。",
  "sizeBytes": 1024, "sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
  "expiresAt": "2030-01-02T00:00:00Z"
}
'''.encode('utf-8')
    module.parse_payload(payload, 'ExampleOrg/synthetic-ledger')
    module.create_exclusive(output / 'payload.json', payload)

    def signed(raw, private=key):
        with module.pipe_bytes(private) as fd:
            signature = crypto.run(['dgst', '-sha256', '-sign', module.fd_path(fd)], raw, pass_fds=(fd,))
            return module.wrap(raw, signature)

    valid = signed(payload)
    signature = base64.b64decode(json.loads(valid)['signature'])
    other = crypto.run(['ecparam', '-name', 'prime256v1', '-genkey', '-noout'])
    variants = {
        'valid.json': valid,
        'tampered.json': module.wrap(payload.replace(b'"sizeBytes": 1024', b'"sizeBytes": 2048'), signature),
        'wrong-key.json': signed(payload, other),
        'expired.json': signed(payload.replace(b'2030-01-02T00:00:00Z', b'2029-12-31T00:00:00Z')),
        'invalid-der.json': module.wrap(payload, b'\x31' + signature[1:]),
        'sequence-rollback.json': signed(payload.replace(b'"sequence": 11', b'"sequence": 10')),
        'version-rollback.json': signed(payload.replace(b'"sequence": 11', b'"sequence": 12')
                                       .replace(b'20900000', b'20800000').replace(b'2.9.0', b'2.8.0')),
        'same-sequence.json': signed(payload.replace(b'"sizeBytes": 1024', b'"sizeBytes": 2048')),
    }
    for name, envelope in variants.items():
        module.create_exclusive(output / name, envelope)


if __name__ == '__main__':
    main()
