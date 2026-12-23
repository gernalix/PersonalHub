#!/usr/bin/env python3
"""Verify Play bundle integrity and its public upload-certificate identity."""
import argparse
from pathlib import Path
import re
import subprocess
import sys


def run_public_tool(command):
    result = subprocess.run(command, capture_output=True, text=True, timeout=120)
    if result.returncode:
        raise ValueError('signature inspection failed')
    return result.stdout + result.stderr


def fingerprint(text):
    match = re.search(r'SHA256:\s*([0-9A-Fa-f:]{95})', text)
    if not match:
        raise ValueError('public SHA-256 certificate fingerprint missing')
    return match[1].replace(':', '').lower()


def validate(bundle, certificate):
    language = ['-J-Duser.language=en', '-J-Duser.country=US']
    verification = run_public_tool(['jarsigner', *language, '-verify', str(bundle)])
    if 'jar verified.' not in verification or 'unsigned entries' in verification:
        raise ValueError('bundle is unsigned or contains unverified entries')
    actual = run_public_tool(['keytool', *language, '-printcert', '-jarfile', str(bundle)])
    if re.search(r'CN\s*=\s*Android Debug(?:,|\s*$)', actual, flags=re.I | re.M):
        raise ValueError('Android Debug signing identity is forbidden for Play upload')
    expected = run_public_tool(['keytool', *language, '-printcert', '-file', str(certificate)])
    actual_hash = fingerprint(actual)
    if actual_hash != fingerprint(expected):
        raise ValueError('bundle signer does not match the selected Play upload certificate')
    return actual_hash


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('bundle', type=Path)
    parser.add_argument('--certificate', required=True, type=Path)
    args = parser.parse_args()
    try:
        digest = validate(args.bundle, args.certificate)
    except (ValueError, OSError, subprocess.TimeoutExpired) as exc:
        print('PLAY_SIGNING=FAIL ' + str(exc), file=sys.stderr)
        return 1
    print('PLAY_SIGNING=PASS certificate_sha256=' + digest)
    return 0


if __name__ == '__main__':
    sys.exit(main())
