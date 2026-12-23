#!/usr/bin/env python3
"""Derive signed QA APKs from a verified Play AAB without exposing passwords."""
import argparse
import hashlib
import os
from pathlib import Path
import resource
import subprocess
import tempfile

from check_play_signing import validate
from read_signing_credentials import read_signing


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bundle', type=Path, required=True)
    parser.add_argument('--bundletool', type=Path, required=True)
    parser.add_argument('--certificate', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument('--universal', action='store_true')
    modes.add_argument('--device-spec', type=Path)
    args = parser.parse_args()
    os.umask(0o077)
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    if args.output.exists():
        raise ValueError('output already exists; preserve the tested artifact')
    validate(args.bundle, args.certificate)
    signing = read_signing(play=True)
    runtime = Path(os.environ.get('XDG_RUNTIME_DIR', f'/run/user/{os.getuid()}'))
    if not runtime.is_dir() or runtime.stat().st_uid != os.getuid():
        raise ValueError('private runtime directory unavailable')
    with tempfile.TemporaryDirectory(prefix='personalhub-play-signing-', dir=runtime) as private:
        passwords = []
        for name in ('ANDROID_SHARED_STORE_PASSWORD', 'ANDROID_SHARED_KEY_PASSWORD'):
            path = Path(private) / name
            path.touch(mode=0o600)
            path.write_text(signing[name] + '\n')
            passwords.append(path)
        command = ['java', '-jar', str(args.bundletool.resolve()), 'build-apks',
                   '--bundle=' + str(args.bundle.resolve()), '--output=' + str(args.output.resolve()),
                   '--ks=' + signing['ANDROID_SHARED_STORE_FILE'],
                   '--ks-key-alias=' + signing['ANDROID_SHARED_KEY_ALIAS'],
                   '--ks-pass=file:' + str(passwords[0]), '--key-pass=file:' + str(passwords[1])]
        command += ['--mode=universal'] if args.universal else ['--device-spec=' + str(args.device_spec.resolve())]
        environment = {k: v for k, v in os.environ.items() if k not in {
            'BWS_ACCESS_TOKEN', 'ANDROID_SHARED_STORE_PASSWORD', 'ANDROID_SHARED_KEY_PASSWORD'}}
        result = subprocess.run(command, env=environment, capture_output=True, timeout=300)
        if result.returncode:
            raise ValueError('bundletool derivation failed; diagnostic suppressed to protect signing material')
    with args.output.open('rb') as stream:
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
    print(f'PLAY_APKS=PASS path={args.output} sha256={digest}')


if __name__ == '__main__':
    try:
        main()
    except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired) as exc:
        raise SystemExit('PLAY_APKS=FAIL ' + str(exc)) from None
