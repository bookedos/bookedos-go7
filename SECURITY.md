# Security policy

## Reporting a problem

Please report security problems privately, never in a public issue:

- GitHub: the repository's Security tab, "Report a vulnerability" (private advisory), or
- without a GitHub account: the contact form at https://bookedos.dev/contact/ with the topic Security

Include the device, the BookedOS build (Settings > About BookedOS Device), what an attacker could do, and the steps to
reproduce. We read every report, agree a fix and a disclosure date with you, and credit you in the
release notes if you wish.

## Supported releases

Security fixes go to the latest release, and every device gets them as an ordinary update.

## How updates are protected

- Update lists are signed with an ECDSA P-256 release key. The device only accepts lists signed by a release key
  that a separate offline root key has authorised, and it checks the root's key list before every update check.
- Every download is checked against its signed size and SHA-256 hash, again by the root engine before anything is
  written, and a new system is read back and checked before it is started.
- A device never installs an older build than the one it runs, and never accepts an update list older than one it
  has already seen.
- If a new system fails to start twice, the device restores the previous system on the third start.
- If the root key itself were ever lost or compromised, devices would be recovered with the cable installer.

## Key fingerprints

Published with the first release, here and on bookedos.dev/security/.
