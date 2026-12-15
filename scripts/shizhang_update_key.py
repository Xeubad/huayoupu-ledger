"""在 macOS 上保管拾账生产清单签名密钥，并测试本地加密备份。"""
import argparse
from contextlib import contextmanager
import hashlib
import hmac
import importlib.util
import os
from pathlib import Path
import pwd
import re
import resource
import secrets
import stat
import sys
import tempfile

if 'shizhang_update_manifest' not in sys.modules:
    spec = importlib.util.spec_from_file_location('shizhang_update_manifest',
                                                 Path(__file__).resolve().with_name('shizhang-update-manifest.py'))
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
from shizhang_update_manifest import (ManifestError, OpenSSL, PUBLIC_KEY, SPKI_P256, create_exclusive, fd_path,
                                      pipe_bytes, read_limit, require, run_tool, trusted_file)

USER_HOME = Path(pwd.getpwuid(os.getuid()).pw_dir)
DEFAULT_DIRECTORY = USER_HOME / 'Library' / 'Application Support' / 'ShiZhang Update Signing'
LOGIN_KEYCHAIN = USER_HOME / 'Library' / 'Keychains' / 'login.keychain-db'
HELPER = 'shizhang-keychain'
PRIMARY = 'manifest-key.encrypted.pem'
BACKUP = 'manifest-key.backup.encrypted.pem'
CHALLENGE_PREFIX = b'\x00SHIZHANG-STABLE KEY RECOVERY SELF-TEST\xff\x00'


def private_directory(directory):
    info = directory.lstat()
    require(directory.resolve() == directory and stat.S_ISDIR(info.st_mode) and info.st_uid == os.getuid()
            and stat.S_IMODE(info.st_mode) == 0o700, '密钥目录须为本机当前用户的 0700 普通目录')


@contextmanager
def private_file(path, directory):
    private_directory(directory)
    require(path.parent == directory, '文件须位于指定密钥目录')
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    try:
        info = os.fstat(fd)
        require(stat.S_ISREG(info.st_mode) and info.st_uid == os.getuid() and info.st_nlink == 1
                and stat.S_IMODE(info.st_mode) == 0o600 and 0 < info.st_size <= 4096,
                '密钥文件须为本机当前用户的 0600 普通文件')
        yield fd
    finally:
        os.close(fd)


def validate_public(public):
    require(len(public) == 91 and public.startswith(SPKI_P256), '备份公钥不是 P-256 X.509 SPKI DER')


def generate(crypto, passphrase):
    require(crypto.run(['version']).startswith(b'OpenSSL 3.'), '加密备份需要已验证的 OpenSSL 3')
    # OpenSSL 在进程内生成 P-256，直接写加密 PKCS#8 到 stdout。没有明文密钥文件或 Python 明文私钥对象。
    with pipe_bytes(passphrase + b'\n') as pass_fd:
        encrypted = crypto.run(['genpkey', '-algorithm', 'EC', '-pkeyopt', 'ec_paramgen_curve:P-256',
                                '-aes-256-cbc', '-pass', f'fd:{pass_fd}'], pass_fds=(pass_fd,))
    require(encrypted.startswith(b'-----BEGIN ENCRYPTED ' + b'PRIVATE KEY-----\n'), 'OpenSSL 未返回加密 PKCS#8')
    # 重包为具有明确 PBKDF2 工作因子和 PRF 的 PKCS#8，口令分别走独立输入管道。
    with pipe_bytes(passphrase + b'\n') as old_fd, pipe_bytes(passphrase + b'\n') as new_fd:
        encrypted = crypto.run(['pkcs8', '-topk8', '-v2', 'aes-256-cbc', '-v2prf', 'hmacWithSHA256', '-iter',
                                '600000', '-passin', f'fd:{old_fd}', '-passout', f'fd:{new_fd}'],
                               encrypted, pass_fds=(old_fd, new_fd))
    with pipe_bytes(encrypted) as key_fd:
        public = public_from_key(crypto, key_fd, passphrase)
    validate_public(public)
    return encrypted, public


def public_from_key(crypto, key_fd, passphrase):
    with pipe_bytes(passphrase + b'\n') as pass_fd:
        return crypto.run(['pkey', '-in', fd_path(key_fd), '-passin', f'fd:{pass_fd}', '-pubout', '-outform', 'DER'],
                          pass_fds=(pass_fd, key_fd))


def sign_bytes(crypto, key_fd, passphrase, payload):
    with pipe_bytes(passphrase + b'\n') as pass_fd:
        return crypto.run(['dgst', '-sha256', '-sign', fd_path(key_fd), '-passin', f'fd:{pass_fd}'], payload,
                          pass_fds=(pass_fd, key_fd))


def check_copies(crypto, directory, primary, backup, passphrase, public):
    validate_public(public)
    for path in (primary, backup):
        with private_file(path, directory) as key_fd:
            observed = public_from_key(crypto, key_fd, passphrase)
        require(hmac.compare_digest(observed, public), '加密副本导出公钥与内嵌公钥不一致')
    # 首字节 NUL 保证自验的原始字节不可能被解析为客户端更新清单。
    challenge = CHALLENGE_PREFIX + secrets.token_bytes(32)
    with private_file(backup, directory) as key_fd:
        signature = sign_bytes(crypto, key_fd, passphrase, challenge)
    crypto.verify(public, challenge, signature)


def keychain(helper, operation, passphrase=None):
    require(sys.platform == 'darwin', '生产密钥操作需要 macOS')
    require(LOGIN_KEYCHAIN.resolve() == LOGIN_KEYCHAIN and not LOGIN_KEYCHAIN.is_symlink(), '本机 login Keychain 路径不符')
    info = LOGIN_KEYCHAIN.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_uid == os.getuid() and not info.st_mode & 0o022,
            '本机 login Keychain 须由当前用户保管')
    result = run_tool(trusted_file(helper), [operation, LOGIN_KEYCHAIN], passphrase, timeout=15)
    if operation == 'get':
        require(re.fullmatch(b'[0-9a-f]{64}', result), 'Keychain 口令格式无效')
    else:
        require(not result, 'Keychain 助手出现意外输出')
    return result


def locally_verified(crypto, public):
    directory = DEFAULT_DIRECTORY
    private_directory(directory)
    passphrase = keychain(directory / HELPER, 'get')
    check_copies(crypto, directory, directory / PRIMARY, directory / BACKUP, passphrase, public)
    return passphrase


def sign_local(raw, public, crypto):
    passphrase = locally_verified(crypto, public)
    with private_file(DEFAULT_DIRECTORY / PRIMARY, DEFAULT_DIRECTORY) as key_fd:
        return sign_bytes(crypto, key_fd, passphrase, raw)


def initialize(crypto):
    directory = DEFAULT_DIRECTORY
    private_directory(directory.parent)
    require(not os.path.lexists(directory) and not os.path.lexists(PUBLIC_KEY),
            '密钥目录或内嵌公钥已存在，停止覆盖')
    require(crypto.run(['version']).startswith(b'OpenSSL 3.'), '密钥初始化需要已验证的 OpenSSL 3')
    # 先确认本机 Keychain 可读写且槽位为空。编译器只接触公开的助手源文件。
    source = trusted_file(Path(__file__).resolve().with_name('shizhang-update-keychain.c'))
    staging = Path(tempfile.mkdtemp(prefix='shizhang-key-helper-', dir=directory.parent))
    private_directory(staging)
    staging_helper = staging / HELPER
    run_tool(trusted_file('/usr/bin/clang'), ['-Wall', '-Wextra', '-Werror', '-Wno-deprecated-declarations',
                                            '-framework', 'Security', '-framework', 'CoreFoundation',
                                            source, '-o', staging_helper])
    keychain(staging_helper, 'absent')
    directory.mkdir(mode=0o700)
    private_directory(directory)
    helper = directory / HELPER
    # 以同一签名二进制、最终所在路径建立 Keychain ACL。
    create_exclusive(helper, staging_helper.read_bytes(), 0o700)
    keychain(helper, 'absent')
    passphrase = secrets.token_hex(32).encode('ascii')
    encrypted, public = generate(crypto, passphrase)
    keychain(helper, 'add', passphrase)
    create_exclusive(directory / PRIMARY, encrypted, 0o600)
    create_exclusive(directory / BACKUP, encrypted, 0o600)
    recovered = locally_verified(crypto, public)
    require(hmac.compare_digest(passphrase, recovered), 'Keychain 回读的口令不一致')
    PUBLIC_KEY.parent.mkdir(parents=True, exist_ok=True)
    create_exclusive(PUBLIC_KEY, public)
    require(hmac.compare_digest(read_limit(PUBLIC_KEY, 512), public), '内嵌公钥文件回读不一致')
    return public


def main():
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    old_mask = os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=('initialize', 'check-backup'))
    parser.add_argument('--openssl', required=True, help='经确认的本机 OpenSSL 3 绝对路径')
    args = parser.parse_args()
    try:
        crypto = OpenSSL.from_path(args.openssl)
        if args.command == 'initialize':
            public = initialize(crypto)
        else:
            public = read_limit(PUBLIC_KEY, 512)
            locally_verified(crypto, public)
        print(f'本机 Keychain 与加密备份回读验证通过。SPKI SHA-256 {hashlib.sha256(public).hexdigest()}')
    except (ManifestError, OSError) as problem:
        print(f'密钥操作终止。{problem}', file=sys.stderr)
        return 1
    finally:
        os.umask(old_mask)
    return 0


if __name__ == '__main__':
    sys.exit(main())
