# Security and privacy

Report security issues through [private vulnerability reporting](https://github.com/gernalix/PersonalHub/security/advisories/new) when available. If this option is unavailable, contact the maintainer privately. Keep sensitive details out of public issues, comments and pull requests.

Use synthetic data to reproduce a problem. Exclude credentials, device IDs, personal messages and contacts, payment details, location history, backups, logs, screenshots and signed packages from submissions.

Before committing or publishing any branch, review the staged diff, filenames and outgoing history for private material. Remove any sensitive data before pushing. The hosted Public source workflow runs `tools/check_public_source.py` and scans history using Gitleaks with redaction. These checks complement manual review. A failed check after a public push cannot prevent earlier exposure. If a credential was published, revoke or rotate it through its provider immediately and inform the maintainer privately.

Keep workflow permissions at `contents: read`. Review changes to workflow files, wrapper binaries, tool downloads and dependency hashes before running external contributions. Pin dependencies to full commit SHAs in the Actions lockfile and check each workflow reference against its lock entry. Personal signing identities and production services must stay outside public automation.
